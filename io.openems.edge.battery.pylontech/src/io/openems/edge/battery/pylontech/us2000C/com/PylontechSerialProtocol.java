package io.openems.edge.battery.pylontech.us2000C.com;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Hashtable;
import java.util.Objects;
import java.util.logging.Logger;
/**
 * PYLONTECH serial communication protocol
 * 
 * Java port of pylontech.py without external dependencies.
 *
 * <p>
 * The class expects a line-oriented serial connection where frames end with
 * '\r'.
 */
public class PylontechSerialProtocol {

	public static final long TIMEOUT_MILLI = 1500l;
	public static final long FACTOR_MILLI_TO_NANO = 1000000l;

	public static final int CMD_KEY_GET_ANALOG_VALUE = 0x42;
	public static final int CMD_KEY_GET_ALARM_INFO = 0x44;
	public static final int CMD_KEY_GET_SYSTEM_PARAMETERS = 0x47;
	public static final int CMD_KEY_GET_MANUFACTURER_INFO = 0x51;
	public static final int CMD_KEY_GET_MANAGEMENT_INFO = 0x92;
	
	public static final int CMD_KEY_SET_CHARGE_DISCHARGE_MANAGEMENT = 0x94; // INFO-Block = 9 Bytes
																// 1 byte = (same as address)
																// 2 bytes: Recommended charge voltage upper limit
																// 2 bytes: Recommended discharge voltage lower limit
																// 2 bytes: Max. charge current
																// 2 bytes: Min. discharge current (negative value)
	public static final int CMD_KEY_GET_SERIAL_NUMBER = 0x93;
	
	public static enum CMD_DESCRIPTORS {
		CMD_GET_ANALOG_VALUE(CMD_KEY_GET_ANALOG_VALUE,"getAnalogValue"), 
		CMD_GET_ALARM_INFO(CMD_KEY_GET_ALARM_INFO,"getAlarmInfo"), 
		CMD_GET_SYSTEM_PARAMETERS(CMD_KEY_GET_SYSTEM_PARAMETERS,"getSystemParameters"),
		CMD_GET_PROTOCOL_VERSION(0x4F,"getProtocolVersion"), 
		CMD_GET_MANUFACTURER_INFO(CMD_KEY_GET_MANUFACTURER_INFO,"getManufacturerInfo"), 
		CMD_GET_MANAGEMENT_INFO(CMD_KEY_GET_MANAGEMENT_INFO,"getManagementInfo"),
		CMD_GET_SERIAL_NUMBER(CMD_KEY_GET_SERIAL_NUMBER,"getSerialNumber"), 
		CMD_SET_CHARGE_DISCHARGE_MANAGEMENT(CMD_KEY_SET_CHARGE_DISCHARGE_MANAGEMENT, "setChargeDischarge" ), 
		CMD_TURNOFF(0x95),
		CMD_GET_FIRMWARE_INFO(0x96), 
		CMD_RETRIEVE_BATT_BASIC_INFO(0x60), 
		CMD_GET_SYSTEM_ANALOG_DATA(0x61),
		CMD_GET_SYSTEM_ALARM_INFO(0x62), 
		CMD_GET_SYSTEM_CHARGE_DISCHARGE_MANAGEMENT(0x63), 
		CMD_SYSTEM_SHUTDOWN(0x64);

		private int cmd;

		private final String queryName;
		
		private boolean parseable;
		
		private CMD_DESCRIPTORS(int _cmd ) {
			cmd = _cmd;
			queryName = null;
			parseable = false;
		}

		private CMD_DESCRIPTORS(int _cmd, String _queryName) {
			cmd = _cmd;
			queryName = _queryName;
			parseable = true;
		}

		public int getCmd() {
			return cmd;
		}
		
		public boolean isParseable()
		{
			return parseable;
		}
		
		public String getQueryName()
		{
			return queryName;
		}
	}

	@SuppressWarnings("unused")
	private static final Logger LOGGER = Logger.getLogger(PylontechSerialProtocol.class.getName());
	private static final long LINE_TIMEOUT = 500;

	public record Frame(int version, int address, int cid1, int cid2, int infoLength, byte[] info, String asciiFrame,
			byte[] rawFrame) {
	}

	private final SerialReadWrite connection;

	private ByteArrayOutputStream m_receiveBuffer = new ByteArrayOutputStream();

	private long m_receiveStartTime;
	private boolean wattCycleMode = true;

	private final Hashtable<Integer, CMD_DESCRIPTORS> commandTypeMap = new Hashtable<Integer, PylontechSerialProtocol.CMD_DESCRIPTORS>();
	
	public PylontechSerialProtocol(SerialReadWrite _connection) {
		connection = _connection;
		
		for( CMD_DESCRIPTORS value : CMD_DESCRIPTORS.values() )
		{
			commandTypeMap.put(value.getCmd(), value);
		}
	}

	public CMD_DESCRIPTORS getDescriptorByCmd( int cmd )
	{
		return commandTypeMap.get(cmd);
	}
	
	public void startWork() {
		connection.ensurePortIsOpen();

	}

	public static int getFrameChecksum(byte[] frame) {
		int sum = 0;
		for (byte b : frame) {
			sum = (sum + (b & 0xFF)) & 0xFFFF;
		}
		// two's complement (so that sum(frame + checksum) == 0 modulo 0x10000)
		sum = (~sum + 1) & 0xFFFF;
		return sum;
	}

	public static int getInfoLength(byte[] info) {
		int lenId = info.length*2;
		if (lenId == 0) {
			return 0;
		}

		int lenIdSum = (lenId & 0xF) + ((lenId >> 4) & 0xF) + ((lenId >> 8) & 0xF);
		int lenIdModulo = lenIdSum % 16;
		int lenIdInvertPlusOne = 0b1111 - lenIdModulo + 1;
		return (lenIdInvertPlusOne << 12) + lenId;
	}

	public void sendCmd(int address, CMD_DESCRIPTORS i_cmdDescr, byte[] info) throws IOException {
		sendCmdRaw(address, i_cmdDescr.getCmd(), info);
	}

	public void sendCmdWithAddressInfo(int address, CMD_DESCRIPTORS i_cmdDescr) throws IOException {
		byte[] bdEvId = new byte[] { (byte)address};

		sendCmdRaw(address, i_cmdDescr.getCmd(), bdEvId);
	}

	public void sendCmd(int address, CMD_DESCRIPTORS i_cmdDescr) throws IOException {
		sendCmdRaw(address, i_cmdDescr.getCmd());
	}

	public void sendCmdRaw(int address, int cmd, byte[] info) throws IOException {
		byte[] rawFrame = encodeCmd(address, 0x46, cmd, info == null ? new byte[0] : info);

        /*System.err.println( "Sent: " + new String( rawFrame, StandardCharsets.US_ASCII) );
        StringBuffer hexBuf = new StringBuffer();
        for( int i = 0; i < rawFrame.length; i++ )
        {
        	hexBuf.append( "%02X ".formatted( rawFrame[i]));
        }
        System.err.println( "     " + hexBuf.toString() );*/

		connection.writeBytes(rawFrame, rawFrame.length);
	}

	public void sendCmdRaw(int address, int cmd) throws IOException {
		sendCmdRaw(address, cmd, new byte[0]);
	}

	public static byte[] encodeCmd(int address, int cid1, int cid2, byte[] info) {
		int infoLength = getInfoLength(info);

		String head = String.format("%02X%02X%02X%02X%04X", 0x20, address, cid1, cid2, infoLength);
		byte[] headAscii = head.getBytes(StandardCharsets.US_ASCII);

		// INFO must be sent as ASCII HEX (each byte -> 2 ASCII chars)
		byte[] infoHexAscii = bytesToHex(info).getBytes(StandardCharsets.US_ASCII);

		byte[] frame = concat(headAscii, infoHexAscii);

		int frameChecksum = getFrameChecksum(frame);
		String checksumHex = String.format("%04X", frameChecksum);

		return concat(new byte[] { '~' }, frame, checksumHex.getBytes(StandardCharsets.US_ASCII), new byte[] { '\r' });
	}

	public static byte[] decodeHwFrame(byte[] rawFrame) {
		if (rawFrame == null || rawFrame.length < 7) {
			throw new IllegalArgumentException("Frame is too short");
		}
		if (rawFrame[0] != '~' || rawFrame[rawFrame.length - 1] != '\r') {
			throw new IllegalArgumentException("Invalid frame delimiters");
		}

		// frame: ~ [header+info ascii hex] [4 ascii checksum chars] \r
		byte[] frameData = Arrays.copyOfRange(rawFrame, 1, rawFrame.length - 5);
		byte[] frameChecksum = Arrays.copyOfRange(rawFrame, rawFrame.length - 5, rawFrame.length - 1);

		int gotFrameChecksum = getFrameChecksum(frameData);
		int expected = Integer.parseInt(new String(frameChecksum, StandardCharsets.US_ASCII), 16);
		if (gotFrameChecksum != expected) {
			throw new IllegalArgumentException("Checksum mismatch: got " + String.format("%04X", gotFrameChecksum)
					+ " expected " + String.format("%04X", expected));
		}

		return frameData;
	}

	public static Frame decodeFrame(byte[] frame, byte[] rawFrame) {
		String ascii = new String(frame, StandardCharsets.US_ASCII);
		if (ascii.length() < 12) {
			throw new IllegalArgumentException("Protocol frame too short");
		}

		int version = parseHexByte(ascii.substring(0, 2));
		int address = parseHexByte(ascii.substring(2, 4));
		int cid1 = parseHexByte(ascii.substring(4, 6));
		int cid2 = parseHexByte(ascii.substring(6, 8));
		String infoLenStr = ascii.substring(8, 12);
		int infoLength = (Integer.parseInt(infoLenStr, 16) & 0xFFF) / 2;

		String infoHex = ascii.substring(12);
		byte[] info = hexToBytes(infoHex);

		return new Frame(version, address, cid1, cid2, infoLength, info, ascii, rawFrame);
	}

	public void startReceive() {
		m_receiveBuffer.reset();
		m_receiveStartTime = System.nanoTime();
	}

	public void clearReceiveBuffer() throws Exception {
		int avail;

		while ((avail = connection.bytesAvailable()) > 0) {
			byte[] buffer = new byte[avail];

			int received = connection.readBytes(buffer, avail);

			if (received < avail) {
				throw new Exception("UNEXPECTED number of received bytes!");
			}
		}
		startReceive();
	}

	public static class UnexpectedStartOfFrame extends RuntimeException {
		private static final long serialVersionUID = 1L;

		UnexpectedStartOfFrame() {
			super("UNEXPECTED start of frame character!");
		}
	}

	public static class FrameTimeoutException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		FrameTimeoutException() {
			super("Timeout waiting for frame");
		}
	}

	public Frame receiveOrWait() throws IOException {
		byte[] buffer = new byte[1];

		/*String debugStr = null;

		if( debugStr != null )
		{
			debugStr = debugStr + "\r";
			
		//String debugStr = "~20024600C0220248323231303035453232323130303839F6D8";
			byte[] rawFrame = debugStr.getBytes(StandardCharsets.US_ASCII);

			byte[] f = decodeHwFrame(rawFrame);
			return decodeFrame(f, rawFrame);
		}*/
		
		
		while (connection.bytesAvailable() >= 1) {
			int received = connection.readBytes(buffer, 1);

			if (received == 1) {
				if (m_receiveBuffer.size() == 0) {
					if (buffer[0] != '~') {
						throw new UnexpectedStartOfFrame();
					}
				}

				m_receiveBuffer.write(buffer, 0, 1);

				if (buffer[0] == '\r') {
					byte[] rawFrame = m_receiveBuffer.toByteArray();

					byte[] f = decodeHwFrame(rawFrame);
					return decodeFrame(f, rawFrame);
				}
			}
		}
		if (System.nanoTime() - m_receiveStartTime > FACTOR_MILLI_TO_NANO * TIMEOUT_MILLI) {
			throw new FrameTimeoutException();
		}
		return null;
	}

	private byte[] readLine() throws IOException {
		ByteArrayOutputStream result = new ByteArrayOutputStream();

		long startTime = System.currentTimeMillis();

		byte[] buffer = new byte[1];

		while (true) {
			int received = connection.readBytes(buffer, 1);

			if (received == 1) {
				result.write(buffer);

				if (buffer[0] == '\r' || buffer[0] == '\n') {
					break;
				}
			} else if (System.currentTimeMillis() - startTime > LINE_TIMEOUT) {
				throw new FrameTimeoutException();
			}
		}
		return result.toByteArray();
	}

	public Frame readFrame() throws IOException {
		byte[] rawFrame = readLine();

		byte[] f = decodeHwFrame(rawFrame);
		return decodeFrame(f, rawFrame);
	}

	public Frame getSystemParameters(Integer devId) throws IOException {
		if (devId != null && devId != 0) {
			byte[] bdEvId = new byte[] {devId.byteValue()};
			sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_SYSTEM_PARAMETERS, bdEvId);
		} else {
			sendCmd(2, CMD_DESCRIPTORS.CMD_GET_SYSTEM_PARAMETERS);
		}

		Frame f = readFrame();
		return f;
	}

	public Frame getManagementInfo(int devId) throws IOException {
		byte[] bdEvId = new byte[] {(byte)devId};
		sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_MANAGEMENT_INFO, bdEvId);
		Frame f = readFrame();
		return f;
	}

	public Frame getAlarmInfo(int devId) throws IOException {
		byte[] bdEvId = new byte[] {(byte)devId};
		sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_ALARM_INFO, bdEvId);
		Frame f = readFrame();
		return f;
	}

	public Frame getProtocolVersion(int devId) throws IOException {
		byte[] bdEvId = new byte[] {(byte)devId};
		sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_PROTOCOL_VERSION, bdEvId);
		Frame f = readFrame();
		return f;
	}

	public Frame getModuleSerialNumber(Integer devId) throws IOException {
		if (devId != null && devId != 0) {
			byte[] bdEvId = new byte[] {devId.byteValue()};
			sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_SERIAL_NUMBER, bdEvId);
		} else {
			sendCmd(2, CMD_DESCRIPTORS.CMD_GET_SERIAL_NUMBER);
		}

		Frame f = readFrame();
		return f;
	}

	public Frame getModuleManufacturerInfo(Integer devId) throws IOException {
		if (devId != null && devId != 0) {
			byte[] bdEvId = new byte[] {devId.byteValue()};
			sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_MANUFACTURER_INFO, bdEvId);
		} else {
			sendCmd(2, CMD_DESCRIPTORS.CMD_GET_MANUFACTURER_INFO);
		}

		Frame f = readFrame();

		return f;
	}

	public Frame getValuesSingle(int devId) throws IOException {
		byte[] bdEvId = new byte[] {(byte)devId};
		sendCmd(devId, CMD_DESCRIPTORS.CMD_GET_ANALOG_VALUE, bdEvId);
		Frame f = readFrame();
		return f;
	}

	private static boolean parseBit(int input, int bitNumber) {
		return (input & (1 << bitNumber)) != 0;
	}

	private static int parseHexByte(String twoChars) {
		return Integer.parseInt(twoChars, 16) & 0xFF;
	}

	private static String encodeHexByte(int bt) {
		return String.format("%02X", bt & 0xFF);
	}

	private static byte[] hexToBytes(String hex) {
		if ((hex.length() % 2) != 0) {
			throw new IllegalArgumentException("Hex string has odd length");
		}

		byte[] out = new byte[hex.length() / 2];
		for (int i = 0; i < out.length; i++) {
			int idx = i * 2;
			out[i] = (byte) Integer.parseInt(hex.substring(idx, idx + 2), 16);
		}
		return out;
	}

	@SuppressWarnings("unused")
	private static String bytesToHex(byte[] i_bytes) {
		StringBuilder result = new StringBuilder(i_bytes.length * 2);

		for (int i = 0; i < i_bytes.length; i++) {
			result.append(encodeHexByte(i_bytes[i] & 0xFF));
		}

		return result.toString();
	}

	private static byte[] concat(byte[]... parts) {
		int total = 0;
		for (byte[] p : parts) {
			total += p.length;
		}

		byte[] out = new byte[total];
		int pos = 0;
		for (byte[] p : parts) {
			System.arraycopy(p, 0, out, pos, p.length);
			pos += p.length;
		}
		return out;
	}

	public static byte[] slice(byte[] data, int from) {
		if (from >= data.length) {
			return new byte[0];
		}
		return Arrays.copyOfRange(data, from, data.length);
	}

	public static final class ReadCursor {
		private final byte[] data;
		private int readPos;

		public ReadCursor(byte[] data) {
			this.data = Objects.requireNonNull(data, "data");
			this.readPos = 0;
		}

		public int remaining() {
			return data.length - readPos;
		}

		public byte[] readBytes(int count) {
			ensure(count);
			byte[] out = Arrays.copyOfRange(data, readPos, readPos + count);
			readPos += count;
			return out;
		}

		public String readAscii(int count) {
			return new String(readBytes(count), StandardCharsets.US_ASCII);
		}

		public int readUInt8() {
			ensure(1);
			return data[readPos++] & 0xFF;
		}

		public int readInt16() {
			ensure(2);
			int hi = data[readPos++] & 0xFF;
			int lo = data[readPos++] & 0xFF;
			int value = (hi << 8) | lo;
			if ((value & 0x8000) != 0) {
				value -= 0x10000;
			}
			return value;
		}

		public int readUInt16LsbFirst() {
			ensure(2);
			int lo = data[readPos++] & 0xFF;
			int hi = data[readPos++] & 0xFF;
			return (hi << 8) | lo;
		}

		public int readUInt16() {
			ensure(2);
			int hi = data[readPos++] & 0xFF;
			int lo = data[readPos++] & 0xFF;
			return (hi << 8) | lo;
		}

		public int readUInt24() {
			ensure(3);
			int b1 = data[readPos++] & 0xFF;
			int b2 = data[readPos++] & 0xFF;
			int b3 = data[readPos++] & 0xFF;
			return (b1 << 16) | (b2 << 8) | b3;
		}

		public int getLength() {
			return data.length;
		}

		private void ensure(int count) {
			if (readPos + count > data.length) {
				throw new IllegalArgumentException("Unexpected end of payload at offset " + readPos);
			}
		}
	}
	public record ManufacturerInfo(String deviceName, String softwareVersion, String manufacturerName) {

	}

	public ManufacturerInfo parseManufacturerInfo(byte[] info) {
		ReadCursor c = new ReadCursor(info);
		
		String deviceName = c.remaining() > 10 ? c.readAscii(10) : "unknown";
		String softwareVersion;
		if( c.remaining() >= 2 )
		{
			byte[] versionBytes = c.readBytes(2);
			softwareVersion  = "%c.%c".formatted(('0' + versionBytes[0]), ('0' + versionBytes[1]));
		}
		else
		{
			softwareVersion = "unknown";
		}
		
		String manufacturerName = c.remaining() > 0 ? c.readAscii(c.remaining()) : "unknown";

		return new ManufacturerInfo(deviceName, softwareVersion, manufacturerName);

	}

	public record ProtocolInfo( int protocol )
	{
		
	}
	
	public record ManagementInfo(double chargeVoltageLimit, double dischargeVoltageLimit, double chargeCurrentLimit,
			double dischargeCurrentLimit, boolean chargeEnable, boolean dischargeEnable, boolean chargeImmediately1,
			boolean chargeImmediately2, boolean fullChargeRequest) {

	}

	public ManagementInfo parseManagementInfo(byte[] info) {
		ReadCursor c = new ReadCursor(info);
		@SuppressWarnings("unused")
		int commandValue = c.readUInt8();

		double chargeVoltageLimit = divideBy1000(c.readUInt16());
		double dischargeVoltageLimit = divideBy1000(c.readUInt16());
		double chargeCurrentLimit = toAmp(c.readInt16());
		double dischargeCurrentLimit = toAmp(c.readInt16());

		int statusByte = c.readUInt8();
		boolean chargeEnable = (statusByte & 0b1000_0000) != 0;
		boolean dischargeEnable = (statusByte & 0b0100_0000) != 0;
		boolean chargeImmediately2 = (statusByte & 0b0010_0000) != 0;
		boolean chargeImmediately1 = (statusByte & 0b0001_0000) != 0;
		boolean fullChargeRequest = (statusByte & 0b0000_1000) != 0;

		return new ManagementInfo(chargeVoltageLimit, dischargeVoltageLimit, chargeCurrentLimit, dischargeCurrentLimit,
				chargeEnable, dischargeEnable, chargeImmediately1, chargeImmediately2, fullChargeRequest);
	}

	public record SystemParameters(double cellHighVoltageLimit, double cellLowVoltageLimit, double cellUnderVoltageLimit, 
			double chargeHighTempLimit, double chargeLowTempLimit, double chargeCurrentLimit, 
			double moduleHighVoltageLimit, double moduleLowVoltageLimit,
			double moduleUnderVoltageLimit, double dischargeHighTempLimit, double dischargeLowTempLimit,
			double dischargeCurrentLimit ) {
	}
	
	public SystemParameters parseSystemParameters(byte[] info) {
		ReadCursor c = new ReadCursor(info);
		@SuppressWarnings("unused")
		int commandValue = c.readUInt8();

		double cellHighVoltageLimit = divideBy1000(c.readUInt16());
		double cellLowVoltageLimit = divideBy1000(c.readUInt16());
		double cellUnderVoltageLimit = divideBy1000(c.readUInt16());
		double chargeHighTempLimit = toCelsius(c.readInt16());
		double chargeLowTempLimit = toCelsius(c.readInt16());
		double chargeCurrentLimit = toAmp(c.readInt16());
		double moduleHighVoltageLimit = divideBy1000(c.readUInt16());
		double moduleLowVoltageLimit = divideBy1000(c.readUInt16());
		double moduleUnderVoltageLimit = divideBy1000(c.readUInt16()); 
		double dischargeHighTempLimit = toCelsius(c.readInt16());
		double dischargeLowTempLimit = toCelsius(c.readInt16());
		double dischargeCurrentLimit = toAmp(c.readInt16());

		return new SystemParameters( cellHighVoltageLimit, cellLowVoltageLimit, cellUnderVoltageLimit, 
				chargeHighTempLimit, chargeLowTempLimit, chargeCurrentLimit, 
				moduleHighVoltageLimit, moduleLowVoltageLimit, 
				moduleUnderVoltageLimit, dischargeHighTempLimit, dischargeLowTempLimit, dischargeCurrentLimit );
	}

	public String parseModuleSerialNumber(byte[] info) {
		ReadCursor c = new ReadCursor(info);
		@SuppressWarnings("unused")
		int commandValue = c.readUInt8();
		String moduleSerialNumber = c.readAscii(16);
		return moduleSerialNumber;

	}

	private static AlarmStatus parseAlarmStatus(ReadCursor c) {
		int byteValue = c.readUInt8();

		return AlarmStatus.ofNumber(byteValue);
	}

	public enum AlarmStatus
	{
		NO_ERROR(0),
		BELOW_LOWER_LIMIT(1),
		ABOVE_HIGHER_LIMIT(2),
		OTHER_ERROR(0xF0),
		MULTIPLE_ERROS(0xFE),
		UNDEFINED(0xFF);
		
		int errorCode;
		
		AlarmStatus( int _number )
		{
			errorCode = _number;
		}
		
		public int getErorCode()
		{
			return errorCode;
		}
		
		public static AlarmStatus ofNumber( int number )
		{
			switch( number & 0xFF )
			{
			case 0: return NO_ERROR;
			case 1: return BELOW_LOWER_LIMIT;
			case 2: return ABOVE_HIGHER_LIMIT;
			case 0xF0: return OTHER_ERROR;
			case 0xFE: return MULTIPLE_ERROS;
			default: return UNDEFINED;
			}
		}
		
		public boolean isAboveHighLimit()
		{
			return ( errorCode & 2 ) != 0;
		}

		public boolean isBelowLowLimit()
		{
			return ( errorCode & 1 ) != 0;
		}
		
		public boolean isOtherError()
		{
			return ( errorCode & 0xF0 ) != 0;
		}
	}

	public record AlarmInfo( AlarmStatus sumCellAlarm, AlarmStatus currentAlarm, AlarmStatus systemVoltageAlarm,
			AlarmStatus disChargeCurrentAlarm, boolean isCharging, boolean isDischarging,  boolean isFullyCharged, 
			AlarmExtStatus extStatus, int numberOfCells, AlarmStatus[] cellAlarms, int numberOfSensors,
			AlarmStatus[] temperatureAlarms ) {
	}

	public record AlarmExtStatus( short status1, boolean usingModulePower, 
			boolean dischargeMosfetOn, boolean chargeMosfetOn, 
			short cellOVWarnings ) {
	}

	public AlarmInfo parseAlarm(byte[] info, int address ) {
		ReadCursor c = new ReadCursor(info);
		@SuppressWarnings("unused")
		int dataFlag = c.readUInt8();
		@SuppressWarnings("unused")
		int commandValue = c.readUInt8();
		int numberOfCells = c.readUInt8();

		AlarmStatus[] cellAlarms = new AlarmStatus[numberOfCells];

		AlarmStatus sumCellAlarm = AlarmStatus.NO_ERROR;
		
		for (int i = 0; i < numberOfCells; i++) {
			AlarmStatus cellAlarm = parseAlarmStatus( c );
			
			cellAlarms[i] = cellAlarm;
			
			switch( cellAlarm )
			{
			case NO_ERROR: break;
			case ABOVE_HIGHER_LIMIT:
				sumCellAlarm = ( sumCellAlarm == AlarmStatus.NO_ERROR || sumCellAlarm == AlarmStatus.ABOVE_HIGHER_LIMIT ) ? AlarmStatus.ABOVE_HIGHER_LIMIT : AlarmStatus.MULTIPLE_ERROS; break;
			case BELOW_LOWER_LIMIT:
				sumCellAlarm = ( sumCellAlarm == AlarmStatus.NO_ERROR || sumCellAlarm == AlarmStatus.BELOW_LOWER_LIMIT ) ? AlarmStatus.BELOW_LOWER_LIMIT : AlarmStatus.MULTIPLE_ERROS; break;
			case OTHER_ERROR:
				sumCellAlarm = ( sumCellAlarm == AlarmStatus.NO_ERROR || sumCellAlarm == AlarmStatus.OTHER_ERROR ) ? AlarmStatus.OTHER_ERROR : AlarmStatus.MULTIPLE_ERROS; break;
			default:
				sumCellAlarm = AlarmStatus.UNDEFINED;
			}
		}

		int numberOfSensors = c.readUInt8();

		AlarmStatus[] temperatureAlarms = new AlarmStatus[numberOfSensors];

		for (int i = 0; i < numberOfSensors; i++) {
			temperatureAlarms[i] = parseAlarmStatus(c);
		}

		AlarmStatus chargeCurrentAlarm = parseAlarmStatus(c);
		AlarmStatus systemVoltageAlarm = parseAlarmStatus(c);
		AlarmStatus disChargeCurrentAlarm = parseAlarmStatus(c);

		short status1 = ( short )c.readUInt8();
		
		int status2 = c.readUInt8();

		boolean usingModulePower = parseBit( status2, 3 );
		boolean dischargeMosfetOn = parseBit( status2, 2 );
		boolean chargeMosfetOn = parseBit( status2, 1 );
		
		int status3 = c.readUInt8();
		
		boolean isCharging = parseBit( status3, 7 );
		boolean isDischarging = parseBit( status3, 6 );
		boolean isFullyCharged = parseBit( status3, 3 );
		
		short status_4_5 = ( short )c.readUInt16LsbFirst();
		
		AlarmExtStatus extStatus = new AlarmExtStatus(status1, usingModulePower, dischargeMosfetOn, chargeMosfetOn, status_4_5 );

		return new AlarmInfo( sumCellAlarm, chargeCurrentAlarm,
				systemVoltageAlarm, disChargeCurrentAlarm, isCharging, isDischarging, isFullyCharged, extStatus, numberOfCells, cellAlarms, numberOfSensors, temperatureAlarms );
	}

	public record ModuleValues( double current, double voltage,
			double power, double remainingCapacity, double totalCapacity, double stateOfCharge, int cycleNumber, int numberOfCells, double[] cellVoltages, int numberOfTemperatures,
			double averageBmsTemperature, double[] groupedCellsTemperatures ) {
	}

	private ModuleValues parseModuleValues(ReadCursor c) {
		int numberOfCells = c.readUInt8();

		double[] cellVoltages = new double[numberOfCells];

		for (int i = 0; i < numberOfCells; i++) {
			cellVoltages[i] = toVolt(c.readInt16());
		}

		int numberOfTemperatures = c.readUInt8();

		double averageBmsTemperature = toCelsius(c.readInt16());

		int groupedCount = Math.max(0, numberOfTemperatures - 1);

		double[] groupedCellsTemperatures = new double[groupedCount];

		for (int i = 0; i < groupedCount; i++) {
			groupedCellsTemperatures[i] = toCelsius(c.readInt16());
		}

		double current = toAmp(c.readInt16());
		
		if( wattCycleMode )
		{
			current = current / 100.0;
		}
		
		double voltage = toVolt(c.readUInt16());
		double power = current * voltage;

		double remainingCapacity1 = divideBy1000(c.readUInt16());
		int userDefinedItems = c.readUInt8();
		double totalCapacity1 = divideBy1000(c.readUInt16());
		int cycleNumber = c.readUInt16();

		double remainingCapacity = remainingCapacity1;
		double totalCapacity = totalCapacity1;
		if (userDefinedItems > 2) {
			remainingCapacity = divideBy1000(c.readUInt24());
			totalCapacity = divideBy1000(c.readUInt24());
		}
		double stateOfCharge = remainingCapacity / totalCapacity;

		return new ModuleValues(current, voltage, power, remainingCapacity, totalCapacity, stateOfCharge,
				cycleNumber, numberOfCells, cellVoltages, numberOfTemperatures, averageBmsTemperature,
				groupedCellsTemperatures  );
	}

	public ModuleValues parseValuesSingle(byte[] info) {
		ReadCursor c = new ReadCursor(info);

		// command value == addr
		@SuppressWarnings("unused")
		int commandValue = c.readUInt8();

		@SuppressWarnings("unused")
		int numberOfModule = c.readUInt8();
		return parseModuleValues(c);
	}

	private static double divideBy1000(int value) {
		return value / 1000.0;
	}

	private static double toVolt(int value) {
		return value / 1000.0;
	}

	private static double toAmp(int value) {
		return value / 10.0;
	}

	private static double toCelsius(int value) {
		return (value - 2731) / 10.0;
	}

	public void setWattCycleMode(boolean _wattCycleMode) {
		wattCycleMode = _wattCycleMode;
	}

}