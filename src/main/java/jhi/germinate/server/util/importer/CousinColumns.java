package jhi.germinate.server.util.importer;

import org.jooq.*;
import org.jooq.impl.*;

import java.util.*;

/**
 * COUSIN: writes the conservation (germinatebase.conservation, E ex-situ / I in-situ) and the EURISCO / in-situ MCPD
 * descriptors (mcpd columns and the link tables of the coded ones) of the server migration V4.26.12.08.200. The jOOQ
 * classes of the codegen jar don't know them, hence plain names.
 * <p>
 * Not validated yet: a value that doesn't fit (a code not in its table, a yes/no that isn't 0 or 1, an unknown
 * conservation) is left out. Only the values given are written (an empty cell changes nothing), in import and update mode.
 * Without a CONSERVATION value, a germplasm with STORAGE 60 (in situ) becomes in-situ.
 */
public class CousinColumns
{
	public static final String CONSERVATION = "CONSERVATION";

	/** The attribute of the last update of a germplasm (see touchLastUpdate) */
	public static final String LAST_UPDATE             = "LASTUPDATE";
	public static final String LAST_UPDATE_DESCRIPTION = "Last update of this germplasm";

	/** Text columns of mcpd, by descriptor */
	private static final Map<String, String> TEXT_COLUMNS = new LinkedHashMap<>();
	/** 0/1 columns of mcpd */
	private static final List<String> YES_NO = List.of("AEGISSTAT", "HISTORIC");
	/** Coded descriptors with several values: descriptor -> { link table, code table } */
	private static final Map<String, String[]> CODE_LINKS = new LinkedHashMap<>();
	/** Upper case values */
	private static final Set<String> UPPER = Set.of("NICODE", "LIAISONCODE");

	/** Every descriptor handled here */
	public static final Set<String> NAMES = new LinkedHashSet<>();

	static
	{
		TEXT_COLUMNS.put("NICODE", "nicode");
		TEXT_COLUMNS.put("INSTNAME", "instname");
		TEXT_COLUMNS.put("LIAISONCODE", "liaisoncode");
		TEXT_COLUMNS.put("LIAISONNAME", "liaisonname");
		TEXT_COLUMNS.put("ACCEURL", "acceurl");

		CODE_LINKS.put("POPSRC", new String[]{"mcpd_popsrc", "populationsource"});
		CODE_LINKS.put("SITEPROT", new String[]{"mcpd_siteprot", "siteprotection"});
		CODE_LINKS.put("CONSACTION", new String[]{"mcpd_consaction", "consaction"});

		NAMES.add(CONSERVATION);
		NAMES.addAll(TEXT_COLUMNS.keySet());
		NAMES.addAll(YES_NO);
		NAMES.addAll(CODE_LINKS.keySet());
	}

	/**
	 * @param values  descriptor (upper case) -> value of the sheet (null or empty: nothing changes)
	 * @param storage the STORAGE value of the row (null when not known)
	 */
	public static void write(DSLContext context, Integer germplasmId, Map<String, String> values, String storage)
	{
		if (germplasmId == null)
			return;

		try
		{
			Field<Integer> mcpdId = DSL.field(DSL.name("mcpd", "germinatebase_id"), SQLDataType.INTEGER);
			boolean hasMcpd = context.fetchExists(DSL.table(DSL.name("mcpd")), mcpdId.eq(germplasmId));

			String conservation = null;

			for (Map.Entry<String, String> entry : values.entrySet())
			{
				String name = entry.getKey();
				String value = entry.getValue() == null ? null : entry.getValue().replace(' ', ' ').trim();
				if (value == null || value.isEmpty())
					continue;

				if (name.equals(CONSERVATION))
				{
					String letters = value.toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
					if (letters.equals("I") || letters.startsWith("IN"))
						conservation = "I";
					else if (letters.equals("E") || letters.startsWith("EX"))
						conservation = "E";
				}
				else if (!hasMcpd)
				{
					// The columns and link tables belong to the mcpd row
				}
				else if (TEXT_COLUMNS.containsKey(name))
				{
					context.update(DSL.table(DSL.name("mcpd")))
						   .set(DSL.field(DSL.name(TEXT_COLUMNS.get(name)), SQLDataType.CLOB), UPPER.contains(name) ? value.toUpperCase(Locale.ROOT) : value)
						   .where(mcpdId.eq(germplasmId))
						   .execute();
				}
				else if (YES_NO.contains(name))
				{
					Integer number = parseInteger(value);
					if (number != null && (number == 0 || number == 1))
						context.update(DSL.table(DSL.name("mcpd")))
							   .set(DSL.field(DSL.name(name.toLowerCase(Locale.ROOT)), SQLDataType.INTEGER), number)
							   .where(mcpdId.eq(germplasmId))
							   .execute();
				}
				else if (CODE_LINKS.containsKey(name))
				{
					String[] tables = CODE_LINKS.get(name);
					Set<Integer> known = new HashSet<>(context.select(DSL.field(DSL.name("id"), SQLDataType.INTEGER)).from(DSL.table(DSL.name(tables[1]))).fetch().getValues(0, Integer.class));
					TreeSet<Integer> codes = new TreeSet<>();
					for (String part : value.split("[;,]"))
					{
						Integer code = parseInteger(part.trim());
						if (code != null && known.contains(code))
							codes.add(code);
					}
					if (codes.isEmpty())
						continue;

					Table<?> link = DSL.table(DSL.name(tables[0]));
					Field<Integer> linkGermplasm = DSL.field(DSL.name(tables[0], "germinatebase_id"), SQLDataType.INTEGER);
					Field<Integer> linkCode = DSL.field(DSL.name(tables[0], "code"), SQLDataType.INTEGER);
					context.deleteFrom(link).where(linkGermplasm.eq(germplasmId)).execute();
					for (Integer code : codes)
						context.insertInto(link, linkGermplasm, linkCode).values(germplasmId, code).execute();
				}
			}

			// STORAGE 60: in situ
			if (conservation == null && storage != null && Arrays.stream(storage.split("[;,]")).map(String::trim).anyMatch("60"::equals))
				conservation = "I";

			if (conservation != null)
				context.update(DSL.table(DSL.name("germinatebase")))
					   .set(DSL.field(DSL.name("conservation"), SQLDataType.CHAR(1)), conservation)
					   .where(DSL.field(DSL.name("id"), SQLDataType.INTEGER).eq(germplasmId))
					   .execute();
		}
		catch (Exception e)
		{
			// The database doesn't have the COUSIN columns (yet): the rest of the import goes on
			e.printStackTrace();
		}
	}

	/**
	 * The additional attribute LASTUPDATE ("Last update of this germplasm") of the germplasm set to the date and time of
	 * the database (YYYY-MM-DD HH:MM:SS), as the server does on every edit (CousinLastUpdate). Made on first use.
	 */
	public static void touchLastUpdate(DSLContext context, Integer germplasmId)
	{
		if (germplasmId == null)
			return;

		try
		{
			Table<?> attributes = DSL.table(DSL.name("attributes"));
			Field<Integer> id = DSL.field(DSL.name("attributes", "id"), SQLDataType.INTEGER);
			Field<String> name = DSL.field(DSL.name("attributes", "name"), SQLDataType.VARCHAR);
			Field<String> target = DSL.field(DSL.name("attributes", "target_table"), SQLDataType.VARCHAR);

			Integer attributeId = context.select(id).from(attributes).where(name.eq(LAST_UPDATE)).and(target.eq("germinatebase")).orderBy(id.desc()).limit(1).fetchOne(id);
			if (attributeId == null)
			{
				context.insertInto(attributes, name, DSL.field(DSL.name("description"), SQLDataType.VARCHAR), DSL.field(DSL.name("datatype"), SQLDataType.VARCHAR), target)
					   .values(LAST_UPDATE, LAST_UPDATE_DESCRIPTION, "text", "germinatebase")
					   .execute();
				attributeId = context.select(id).from(attributes).where(name.eq(LAST_UPDATE)).and(target.eq("germinatebase")).orderBy(id.desc()).limit(1).fetchOne(id);
			}

			Table<?> data = DSL.table(DSL.name("attributedata"));
			Field<Integer> attribute = DSL.field(DSL.name("attributedata", "attribute_id"), SQLDataType.INTEGER);
			Field<Integer> foreign = DSL.field(DSL.name("attributedata", "foreign_id"), SQLDataType.INTEGER);
			context.deleteFrom(data).where(attribute.eq(attributeId)).and(foreign.eq(germplasmId)).execute();
			context.insertInto(data, attribute, foreign, DSL.field(DSL.name("value"), SQLDataType.CLOB))
				   .values(DSL.val(attributeId), DSL.val(germplasmId), DSL.field("DATE_FORMAT(NOW(), '%Y-%m-%d %H:%i:%s')", String.class))
				   .execute();
		}
		catch (Exception e)
		{
			e.printStackTrace();
		}
	}

	private static Integer parseInteger(String value)
	{
		try
		{
			return Integer.parseInt(value.trim());
		}
		catch (Exception e)
		{
			return null;
		}
	}
}
